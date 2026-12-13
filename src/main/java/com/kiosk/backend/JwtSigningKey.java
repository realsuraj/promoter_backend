package com.kiosk.backend;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.channels.FileChannel;
import java.security.SecureRandom;
import java.util.Base64;

final class JwtSigningKey {
  private JwtSigningKey() {}

  static synchronized String load(String configured, Path file) throws IOException {
    if (configured != null && !configured.isBlank()) return validate(configured);
    Path path = file.toAbsolutePath().normalize();
    Files.createDirectories(path.getParent());
    try (var channel = FileChannel.open(path.resolveSibling(path.getFileName()+".lock"),
        StandardOpenOption.CREATE,StandardOpenOption.WRITE); var lock = channel.lock()) {
    if (!Files.exists(path)) {
      byte[] bytes = new byte[48];
      new SecureRandom().nextBytes(bytes);
      String generated = Base64.getEncoder().encodeToString(bytes);
      try {
        if (Files.getFileStore(path.getParent()).supportsFileAttributeView("posix"))
          Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        else Files.createFile(path);
        Files.writeString(path, generated, StandardOpenOption.WRITE);
      } catch (FileAlreadyExistsException concurrentStartup) {
        // Another instance created the shared key. Read it below.
      }
    }
    return validate(Files.readString(path).trim());
    }
  }

  private static String validate(String secret) {
    if (secret.length() < 32 || secret.startsWith("replace-this-secret"))
      throw new IllegalStateException("JWT signing key must contain at least 32 characters.");
    return secret;
  }
}
