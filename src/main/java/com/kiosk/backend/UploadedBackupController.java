package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.ResponseCookie;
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HexFormat;

@RestController
final class UploadedBackupController {
  static final String PATH = AdminSessionController.COOKIE_PATH + "/backup-upload";
  static final String DOWNLOAD_PATH = PATH + "/download";
  static final String RESTORE_PATH = PATH + "/restore";
  static final String SAFETY_DOWNLOAD_PATH = PATH + "/recovery-download";
  private static final SecureRandom RANDOM = new SecureRandom();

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
      @CookieValue(name = AdminSessionController.COOKIE, required = false) String session) {
    authorize(request, session);
    return page(session, HttpStatus.OK, null);
  }

  @PostMapping(value = RESTORE_PATH, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  ResponseEntity<String> restore(HttpServletRequest request,
      @CookieValue(name = AdminSessionController.COOKIE, required = false) String session,
      @RequestParam String csrf, @RequestParam String confirmation, @RequestParam MultipartFile archive) {
    authorize(request, session);
    if (!MessageDigest.isEqual(csrf(session).getBytes(StandardCharsets.UTF_8), csrf.getBytes(StandardCharsets.UTF_8)))
      return page(session,HttpStatus.FORBIDDEN,"The form expired. Reload before restoring.");
    if (!"RESTORE".equals(confirmation))
      return page(session,HttpStatus.BAD_REQUEST,"Type RESTORE to confirm the database replacement.");
    boolean acquired = false;
    try {
      acquired = BackupRestoreGate.tryRestore();
      if (!acquired) return page(session, HttpStatus.SERVICE_UNAVAILABLE, "Database maintenance is in progress. Try again shortly.");
      var result = restoration.restore(authorize(request, session), archive);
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
      return page(session,HttpStatus.INTERNAL_SERVER_ERROR,"Restore could not be completed. The current database was preserved.");
    } finally {
      if (acquired) BackupRestoreGate.finishRestore();
    }
  }

  @GetMapping(SAFETY_DOWNLOAD_PATH)
  void downloadSafetyBackup(HttpServletRequest request, HttpServletResponse response,
      @CookieValue(name = AdminSessionController.COOKIE, required = false) String session,
      @RequestParam String filename) throws IOException {
    var path = restoration.safetyDownload(authorize(request,session),filename);
    var normalized = filename.startsWith(UploadedBackupRestore.SQL_SAFETY_PREFIX)
        ? null : Files.createTempFile("udi-recovery-database-", ".zip");
    try {
      if (normalized != null) DatabaseBackupZip.copyDatabase(path, normalized);
      var download = normalized == null ? path : normalized;
      response.setContentType("application/zip");
      response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
      response.setHeader("X-Content-Type-Options", "nosniff");
      response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(filename).build().toString());
      response.setContentLengthLong(Files.size(download));
      Files.copy(download, response.getOutputStream());
    } finally {
      if (normalized != null) Files.deleteIfExists(normalized);
    }
  }

  @GetMapping(DOWNLOAD_PATH)
  ResponseEntity<byte[]> download(HttpServletRequest request,
      @CookieValue(name = AdminSessionController.COOKIE, required = false) String session) throws IOException {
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
    byte[] nonceBytes = new byte[18];
    RANDOM.nextBytes(nonceBytes);
    String nonce = Base64.getEncoder().encodeToString(nonceBytes);
    String notice = error == null ? "" : "<p role=\"alert\">" + HtmlUtils.htmlEscape(error) + "</p>";
    String latest = restoration.latestSafetyBackup();
    String safety = latest == null ? "" : "<p><a href=\"" + SAFETY_DOWNLOAD_PATH + "?filename=" + HtmlUtils.htmlEscape(latest) + "\">Download the latest pre-restore database ZIP</a></p>";
    return html(status, nonce).body("""
            <!doctype html>
            <html lang="en">
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>Restore database</title>
              <style>
                :root { color-scheme: light dark; font: 16px/1.5 system-ui, sans-serif; --border: #78839566; --muted: #505c6c; --accent: #2459a8; }
                @media (prefers-color-scheme: dark) { :root { --muted: #b5c2d2; --accent: #a5c7ff; } }
                * { box-sizing: border-box; }
                body { max-width: 44rem; margin: clamp(1.25rem, 6vw, 3.5rem) auto; padding: 0 1rem; }
                h1 { margin: 1rem 0 .75rem; font-size: clamp(1.8rem, 5vw, 2.5rem); letter-spacing: -.035em; }
                section { border: 1px solid var(--border); border-radius: .85rem; margin: 1rem 0; padding: clamp(1rem, 4vw, 1.5rem); }
                p { margin: .5rem 0 1rem; }
                a { color: var(--accent); text-underline-offset: .2em; overflow-wrap: anywhere; }
                small { color: var(--muted); }
                form { display: grid; gap: .8rem; justify-items: start; }
                label { font-weight: 600; }
                input, button { font: inherit; max-width: 100%%; }
                input { border: 1px solid var(--border); border-radius: .45rem; padding: .5rem; }
                button { background: #a52b35; color: white; border: 0; border-radius: .5rem; padding: .6rem 1rem; cursor: pointer; font-weight: 600; }
                button:disabled { opacity: .55; cursor: default; }
                [role="status"], [role="alert"] { padding: .65rem .85rem; border: 1px solid var(--border); border-radius: .5rem; }
              </style>
              <main>
                <a href="/#backup">Back to backup</a>
                <h1>Restore database</h1>
                %s
                <section>
                  <p>Restoring replaces database records and ends all sessions. A recovery backup is created first.</p>
                  <p>PostgreSQL .dump files can come from another app version. Matching tables are replaced using shared column names.
                  Extra fields are ignored. New columns use defaults or null, and tables absent from the dump retain their data.
                  Incompatible required values or relationships cancel the restore.</p>
                  <form id="restore-form" action="%s" method="post" enctype="multipart/form-data">
                    <input type="hidden" name="csrf" value="%s">
                    <label for="archive">Database backup file</label>
                    <input type="file" name="archive" id="archive" accept=".dump,.zip,.sql" aria-describedby="formats" required>
                    <small id="formats">PostgreSQL .dump, UDI .zip or UDI .sql up to %d MB</small>
                    <label for="confirmation">Type RESTORE to confirm</label>
                    <input id="confirmation" name="confirmation" pattern="RESTORE" autocomplete="off" spellcheck="false" required>
                    <button id="start-restore" type="submit" disabled>Start restore</button>
                    <span id="restore-status" role="status"></span>
                    <noscript>Enable JavaScript to start a restore from this page.</noscript>
                  </form>
                </section>
                %s
              </main>
              <script nonce="%s">
                const form = document.querySelector('#restore-form');
                const file = form.elements.archive;
                const confirmation = form.elements.confirmation;
                const button = document.querySelector('#start-restore');
                let restoring = false;
                function update() {
                  button.disabled = restoring || file.files.length !== 1 || confirmation.value !== 'RESTORE';
                }
                file.addEventListener('change', update);
                confirmation.addEventListener('input', update);
                form.addEventListener('submit', event => {
                  update();
                  if (button.disabled) {
                    event.preventDefault();
                    return;
                  }
                  restoring = true;
                  update();
                  document.querySelector('#restore-status').textContent = 'Restoring database…';
                });
                window.addEventListener('pageshow', () => {
                  restoring = false;
                  document.querySelector('#restore-status').textContent = '';
                  update();
                });
                update();
              </script>
            </html>
            """.formatted(notice, RESTORE_PATH, csrf(session), UploadedBackup.MAX_UPLOAD_MB, safety, nonce));
  }

  private static ResponseEntity.BodyBuilder html(HttpStatus status) {
    return html(status, null);
  }

  private static ResponseEntity.BodyBuilder html(HttpStatus status, String nonce) {
    String script = nonce == null ? "" : " script-src 'nonce-" + nonce + "';";
    return ResponseEntity.status(status).contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
        .header(HttpHeaders.CACHE_CONTROL,"no-store").header("X-Content-Type-Options","nosniff")
        .header("Content-Security-Policy","default-src 'none';" + script + " style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'");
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
