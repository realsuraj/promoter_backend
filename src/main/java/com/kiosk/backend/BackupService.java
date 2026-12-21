package com.kiosk.backend;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Service
final class BackupService {
  enum State { RUNNING, READY, FAILED }
  record Status(UUID id, State state, String filename, Instant expiresAt) {}
  record Download(InputStream stream, String filename, long bytes) {}

  private static final Duration RETENTION = Duration.ofHours(1);
  private static final DateTimeFormatter TIMESTAMP =
      DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
  private static final org.slf4j.Logger log = LoggerFactory.getLogger(BackupService.class);
  private final PostgresBackup generator;
  private final Path directory;
  private final Path archive;
  private final java.util.concurrent.ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
  private String owner;
  private Status current;
  private int downloads;

  BackupService(PostgresBackup generator, @Value("${kiosk.web-backup-dir}") String directory) {
    this.generator = generator;
    this.directory = Path.of(directory).toAbsolutePath().normalize();
    this.archive = this.directory.resolve("backup.dump");
  }

  @PostConstruct
  void removeInterruptedBackup() {
    delete(directory.resolve("working.dump"));
    delete(directory.resolve("backup.zip"));
    delete(archive);
  }

  synchronized Status status(String userId) {
    return userId.equals(owner) ? current : null;
  }

  synchronized Status start(String userId) {
    if (current != null && current.state() == State.RUNNING && userId.equals(owner)) return current;
    if (downloads > 0 || (current != null && current.state() == State.RUNNING)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "A backup is in progress. Try again shortly.");
    }
    try {
      if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
        Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
      } else {
        Files.createDirectories(directory);
      }
      Files.deleteIfExists(archive);
    } catch (IOException error) {
      log.warn("Unable to prepare the web backup directory", error);
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Backup storage is unavailable.");
    }
    UUID id = UUID.randomUUID();
    String filename = "udi-database-backup-" + TIMESTAMP.format(Instant.now()) + ".dump";
    owner = userId;
    current = new Status(id, State.RUNNING, filename, null);
    worker.execute(() -> generate(id, filename));
    return current;
  }

  synchronized Download open(String userId, UUID id) throws IOException {
    if (!userId.equals(owner) || current == null || !id.equals(current.id())
        || current.state() != State.READY || !current.expiresAt().isAfter(Instant.now())) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "This backup is unavailable. Create a new backup.");
    }
    long bytes = Files.size(archive);
    var input = Files.newInputStream(archive);
    downloads++;
    return new Download(input, current.filename(), bytes);
  }

  synchronized void release() {
    downloads--;
    if (current.expiresAt() != null && !current.expiresAt().isAfter(Instant.now())) expire(current.id());
  }

  synchronized void requireIdleForRestore() {
    if (downloads > 0 || (current != null && current.state() == State.RUNNING))
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Wait for the current backup or download to finish before restoring.");
  }

  synchronized void invalidateAfterRestore() {
    delete(archive);
    current = null;
    owner = null;
  }

  private void generate(UUID id, String filename) {
    try {
      generator.write(archive);
      synchronized (this) {
        current = new Status(id, State.READY, filename, Instant.now().plus(RETENTION));
        worker.schedule(() -> expire(id), RETENTION.toMillis(), TimeUnit.MILLISECONDS);
      }
    } catch (IOException | InterruptedException | RuntimeException error) {
      if (error instanceof InterruptedException) Thread.currentThread().interrupt();
      log.warn("Web backup {} failed", id, error);
      delete(archive);
      synchronized (this) {
        current = new Status(id, State.FAILED, filename, null);
      }
    }
  }

  private synchronized void expire(UUID id) {
    if (downloads == 0 && current != null && current.id().equals(id)) {
      delete(archive);
      current = null;
      owner = null;
    }
  }

  private static void delete(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException error) {
      log.warn("Unable to remove an expired backup file", error);
    }
  }

  @PreDestroy
  void shutdown() {
    worker.shutdownNow();
  }
}
