package com.kiosk.backend;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;

@Component
final class PromoterPhotoFiles {
  static final long MAX_BYTES = 10L * 1024 * 1024;
  private static final long MAX_PIXELS = 25_000_000;
  private static final Set<String> FORMATS = Set.of("JPEG", "PNG");
  private final Path root;

  PromoterPhotoFiles(@Value("${kiosk.promoter-images-dir}") String root) {
    this.root = Path.of(root).toAbsolutePath().normalize();
  }

  BufferedImage read(MultipartFile file) {
    if (file.isEmpty()) throw invalidImage();
    if (file.getSize() > MAX_BYTES)
      throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Choose a photo under 10 MB.");
    try (var input = file.getInputStream(); var stream = new MemoryCacheImageInputStream(input)) {
      var readers = ImageIO.getImageReaders(stream);
      if (!readers.hasNext()) throw invalidImage();
      var reader = readers.next();
      try {
        if (!FORMATS.contains(reader.getFormatName().toUpperCase(java.util.Locale.ROOT))) throw invalidImage();
        reader.setInput(stream, true, true);
        int width = reader.getWidth(0), height = reader.getHeight(0);
        if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS)
          throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a photo up to 25 megapixels.");
        return reader.read(0);
      } finally {
        reader.dispose();
      }
    } catch (IOException error) {
      throw invalidImage();
    }
  }

  Path path(String kind, UUID id, boolean thumbnail) {
    return root.resolve("PROFILE".equals(kind) ? "profile" : "work")
        .resolve(id + (thumbnail ? "-thumb.jpg" : ".jpg"));
  }

  void save(String kind, UUID id, BufferedImage photo) {
    try {
      write(path(kind, id, false), resized(photo, 1920));
      write(path(kind, id, true), resized(photo, 480));
    } catch (IOException error) {
      discard(kind, id);
      throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Photo storage is unavailable.", error);
    }
  }

  void discard(String kind, UUID id) {
    for (boolean thumbnail : new boolean[]{false, true}) {
      try {
        Files.deleteIfExists(path(kind, id, thumbnail));
      } catch (IOException error) {
        LoggerFactory.getLogger(PromoterPhotoFiles.class).warn("Could not remove uncommitted photo {}", id, error);
      }
    }
  }

  private static void write(Path target, BufferedImage image) throws IOException {
    Files.createDirectories(target.getParent());
    var temporary = Files.createTempFile(target.getParent(), "photo-", ".tmp");
    try {
      if (!ImageIO.write(image, "jpeg", temporary.toFile())) throw new IOException("JPEG writer unavailable");
      Files.move(temporary, target);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  private static BufferedImage resized(BufferedImage photo, int maxSide) {
    double scale = Math.min(1d, (double) maxSide / Math.max(photo.getWidth(), photo.getHeight()));
    int width = Math.max(1, (int) Math.round(photo.getWidth() * scale));
    int height = Math.max(1, (int) Math.round(photo.getHeight() * scale));
    var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
    var graphics = image.createGraphics();
    try {
      graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
      graphics.drawImage(photo, 0, 0, width, height, Color.WHITE, null);
    } finally {
      graphics.dispose();
    }
    return image;
  }

  private static ResponseStatusException invalidImage() {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a valid JPEG or PNG photo.");
  }
}
