package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.ResponseCookie;
import org.springframework.core.io.FileSystemResource;
import org.slf4j.LoggerFactory;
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
import java.time.OffsetDateTime;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.nio.file.Files;
import java.sql.SQLException;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;

@RestController
final class UploadedBackupController {
  static final String PATH = AdminSessionController.COOKIE_PATH + "/backup-upload";
  static final String DOWNLOAD_PATH = PATH + "/download";
  static final String RESTORE_PATH = PATH + "/restore";
  static final String SAFETY_DOWNLOAD_PATH = PATH + "/recovery-download";
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm 'UTC'");

  private final TokenService tokens;
  private final UploadedBackup backup;
  private final UploadedBackupRestore restoration;

  UploadedBackupController(TokenService tokens, UploadedBackup backup, UploadedBackupRestore restoration) {
    this.tokens = tokens;
    this.backup = backup;
    this.restoration = restoration;
  }

  @GetMapping(value = PATH, produces = MediaType.TEXT_HTML_VALUE)
  ResponseEntity<String> page(HttpServletRequest request,
      @CookieValue(name = AdminSessionController.COOKIE, required = false) String session,
      @RequestParam(defaultValue = "false") boolean saved) {
    authorize(request, session);
    return page(session, HttpStatus.OK, null, saved);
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
    return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(PATH + "?saved=true"))
        .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
  }

  @PostMapping(value = RESTORE_PATH, consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
  ResponseEntity<String> restore(HttpServletRequest request,
      @CookieValue(name = AdminSessionController.COOKIE, required = false) String session,
      @RequestParam String csrf, @RequestParam String confirmation, @RequestParam String uploadedAt) {
    var actor = authorize(request, session);
    if (!MessageDigest.isEqual(csrf(session).getBytes(StandardCharsets.UTF_8), csrf.getBytes(StandardCharsets.UTF_8)))
      return page(session,HttpStatus.FORBIDDEN,"The form expired. Reload before restoring.");
    if (!"RESTORE".equals(confirmation))
      return page(session,HttpStatus.BAD_REQUEST,"Type RESTORE to confirm the database replacement.");
    OffsetDateTime selected;
    try { selected = OffsetDateTime.parse(uploadedAt); }
    catch (DateTimeParseException invalid) { return page(session,HttpStatus.BAD_REQUEST,"Reload the saved backup information."); }
    try {
      var result = restoration.restore(actor,selected);
      var expired = ResponseCookie.from(AdminSessionController.COOKIE, "").httpOnly(true).secure(request.isSecure())
          .sameSite("Strict").path(AdminSessionController.COOKIE_PATH).maxAge(Duration.ZERO).build();
      return html(HttpStatus.OK).header(HttpHeaders.SET_COOKIE,expired.toString()).body("""
          <!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
          <title>Backup restored</title><style>body{max-width:42rem;margin:3rem auto;padding:0 1.25rem;font:16px/1.5 system-ui,sans-serif;color-scheme:light dark}</style>
          <main><h1>Backup restored successfully</h1><p>Restored %s.</p>
          <p>The pre-restore recovery ZIP is %s. Download it from Backup after signing in.</p>
          <p>All sessions have been cleared. Sign in using the restored super admin account (%s) and its password from the backup.</p>
          <a href="/">Return to sign in</a></main></html>
          """.formatted(HtmlUtils.htmlEscape(result.filename()),HtmlUtils.htmlEscape(result.safetyFilename()),HtmlUtils.htmlEscape(result.restoredAdmin())));
    } catch (ResponseStatusException failure) {
      return page(session,HttpStatus.valueOf(failure.getStatusCode().value()),failure.getReason());
    } catch (IOException | SQLException | InterruptedException | RuntimeException failure) {
      if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
      LoggerFactory.getLogger(UploadedBackupController.class).error("Backup restore did not complete: {}",failure.getClass().getSimpleName());
      return page(session,HttpStatus.INTERNAL_SERVER_ERROR,"Restore could not be completed. Review the saved backup and recovery ZIP before retrying.");
    }
  }

  @GetMapping(SAFETY_DOWNLOAD_PATH)
  ResponseEntity<FileSystemResource> downloadSafetyBackup(HttpServletRequest request,
      @CookieValue(name = AdminSessionController.COOKIE, required = false) String session,
      @RequestParam String filename) throws IOException {
    var path = restoration.safetyDownload(authorize(request,session),filename);
    return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip"))
        .header(HttpHeaders.CACHE_CONTROL,"no-store").header("X-Content-Type-Options","nosniff")
        .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(filename,StandardCharsets.UTF_8).build().toString())
        .contentLength(Files.size(path)).body(new FileSystemResource(path));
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
    return page(session,status,error,false);
  }

  private ResponseEntity<String> page(String session, HttpStatus status, String error, boolean uploaded) {
    var info = backup.info();
    String saved = info == null ? "<p>No backup has been uploaded.</p>" : """
        <p>Saved backup: <a href="%s">%s</a><br>Uploaded %s</p>
        """.formatted(DOWNLOAD_PATH, HtmlUtils.htmlEscape(info.filename()), TIME.format(info.uploadedAt().withOffsetSameInstant(ZoneOffset.UTC)));
    String notice = error == null ? (uploaded ? "<p role=\"status\">Backup ZIP saved successfully. Use Restore Backup below to load its data.</p>" : "")
        : "<p role=\"alert\">" + HtmlUtils.htmlEscape(error) + "</p>";
    String latest = restoration.latestSafetyBackup();
    String safety = latest == null ? "" : "<p>Pre-restore recovery copy: <a href=\"" + SAFETY_DOWNLOAD_PATH + "?filename=" + HtmlUtils.htmlEscape(latest) + "\">" + HtmlUtils.htmlEscape(latest) + "</a></p>";
    String restoreForm = info == null ? "" : """
        <section class="restore"><h2>Restore Backup</h2>
        <p>Restore the saved ZIP into this server's database. This replaces the current records with the backup's records, including users and their passwords. Existing sessions will end. A recovery ZIP of the current database and photos is created first.</p>
        <form action="%s" method="post">
          <input type="hidden" name="csrf" value="%s">
          <input type="hidden" name="uploadedAt" value="%s">
          <label for="confirmation">Type RESTORE to confirm replacement of the current database</label>
          <input id="confirmation" name="confirmation" pattern="RESTORE" autocomplete="off" required>
          <button class="danger" type="submit">Restore backup</button>
        </form></section>
        """.formatted(RESTORE_PATH,csrf(session),HtmlUtils.htmlEscape(info.uploadedAt().toString()));
    return html(status).body("""
            <!doctype html>
            <html lang="en">
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>Backup recovery</title>
              <style>
                :root { color-scheme: light dark; font: 16px/1.5 system-ui, sans-serif; }
                body { max-width: 42rem; margin: 3rem auto; padding: 0 1.25rem; }
                form { display: grid; gap: .75rem; justify-items: start; margin: 1.5rem 0; }
                input, button { font: inherit; max-width: 100%%; }
                button { background: #1c3831; color: white; border: 0; border-radius: .65rem; padding: .6rem 1rem; cursor: pointer; }
                .restore { border-top: 1px solid #888; padding-top: 1rem; margin-top: 2rem; }
                .danger { background: #9b2929; }
              </style>
              <main>
                <a href="/#backup">Back to Backup</a>
                <h1>Backup recovery</h1>
                <p>Save a ZIP of up to 20 MB from Create full backup. Uploading stores the recovery ZIP. The Restore Backup action replaces database records.</p>
                %s
                %s
                <form action="%s" method="post" enctype="multipart/form-data">
                  <input type="hidden" name="csrf" value="%s">
                  <label for="archive">Backup ZIP</label>
                  <input type="file" name="archive" id="archive" accept=".zip,application/zip" required>
                  <button type="submit">Save backup ZIP</button>
                </form>
                %s
                %s
              </main>
            </html>
            """.formatted(saved, notice, PATH, csrf(session),safety,restoreForm));
  }

  private static ResponseEntity.BodyBuilder html(HttpStatus status) {
    return ResponseEntity.status(status).contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
        .header(HttpHeaders.CACHE_CONTROL,"no-store").header("X-Content-Type-Options","nosniff")
        .header("Content-Security-Policy","default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'");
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
