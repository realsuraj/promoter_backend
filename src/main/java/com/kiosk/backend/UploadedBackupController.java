package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.HtmlUtils;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;

@RestController
final class UploadedBackupController {
  static final String PATH = AdminSessionController.COOKIE_PATH + "/backup-upload";
  static final String DOWNLOAD_PATH = PATH + "/download";
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm 'UTC'");

  private final TokenService tokens;
  private final UploadedBackup backup;

  UploadedBackupController(TokenService tokens, UploadedBackup backup) {
    this.tokens = tokens;
    this.backup = backup;
  }

  @GetMapping(value = PATH, produces = MediaType.TEXT_HTML_VALUE)
  ResponseEntity<String> page(HttpServletRequest request,
      @CookieValue(name = AdminSessionController.COOKIE, required = false) String session) {
    authorize(request, session);
    return page(session, HttpStatus.OK, null);
  }

  @PostMapping(value = PATH, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  ResponseEntity<String> update(HttpServletRequest request,
      @CookieValue(name = AdminSessionController.COOKIE, required = false) String session,
      @RequestParam String csrf, @RequestParam MultipartFile archive) throws IOException {
    var actor = authorize(request, session);
    if (!MessageDigest.isEqual(csrf(session).getBytes(StandardCharsets.UTF_8), csrf.getBytes(StandardCharsets.UTF_8))) {
      return page(session, HttpStatus.FORBIDDEN, "The form expired. Select the backup ZIP and try again.");
    }
    try {
      backup.update(actor, archive);
    } catch (ResponseStatusException failure) {
      return page(session, HttpStatus.valueOf(failure.getStatusCode().value()), failure.getReason());
    }
    return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(PATH))
        .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
  }

  @GetMapping(DOWNLOAD_PATH)
  ResponseEntity<byte[]> download(HttpServletRequest request,
      @CookieValue(name = AdminSessionController.COOKIE, required = false) String session) {
    var archive = backup.download(authorize(request, session));
    return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip"))
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .header("X-Content-Type-Options", "nosniff")
        .header(HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment().filename(archive.filename(), StandardCharsets.UTF_8).build().toString())
        .body(archive.bytes());
  }

  private Principal authorize(HttpServletRequest request, String session) {
    if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cross-site backup requests are unavailable.");
    }
    var actor = tokens.backupDownloadUser(session);
    if (!"SUPER_ADMIN".equals(actor.role())) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only super admins can manage uploaded backups.");
    }
    return actor;
  }

  private ResponseEntity<String> page(String session, HttpStatus status, String error) {
    var info = backup.info();
    String saved = info == null ? "<p>No backup has been uploaded.</p>" : """
        <p>Saved backup: <a href="%s">%s</a><br>Uploaded %s</p>
        """.formatted(DOWNLOAD_PATH, HtmlUtils.htmlEscape(info.filename()), TIME.format(info.uploadedAt().withOffsetSameInstant(ZoneOffset.UTC)));
    String notice = error == null ? "" : "<p role=\"alert\">" + HtmlUtils.htmlEscape(error) + "</p>";
    return ResponseEntity.status(status).contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .header("X-Content-Type-Options", "nosniff")
        .header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
        .body("""
            <!doctype html>
            <html lang="en">
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>Update backup</title>
              <style>
                :root { color-scheme: light dark; font: 16px/1.5 system-ui, sans-serif; }
                body { max-width: 42rem; margin: 3rem auto; padding: 0 1.25rem; }
                form { display: grid; gap: .75rem; justify-items: start; margin: 1.5rem 0; }
                input, button { font: inherit; max-width: 100%%; }
                button { background: #1c3831; color: white; border: 0; border-radius: .65rem; padding: .6rem 1rem; cursor: pointer; }
              </style>
              <main>
                <a href="/#backup">Back to Backup</a>
                <h1>Update backup</h1>
                <p>Upload a ZIP of up to 20 MB from Create full backup. Uploading replaces the saved ZIP for recovery.</p>
                %s
                %s
                <form action="%s" method="post" enctype="multipart/form-data">
                  <input type="hidden" name="csrf" value="%s">
                  <label for="archive">Backup ZIP</label>
                  <input type="file" name="archive" id="archive" accept=".zip,application/zip" required>
                  <button type="submit">Upload backup</button>
                </form>
              </main>
            </html>
            """.formatted(saved, notice, PATH, csrf(session)));
  }

  private static String csrf(String session) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(("backup-upload:" + session).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
