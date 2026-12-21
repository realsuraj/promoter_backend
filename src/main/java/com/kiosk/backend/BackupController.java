package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
final class BackupController {
  private final BackupService backups;
  private final TokenService tokens;
  private final AuditEvents audit;

  BackupController(BackupService backups, TokenService tokens, AuditEvents audit) {
    this.backups = backups;
    this.tokens = tokens;
    this.audit = audit;
  }

  @GetMapping("/admin/backup")
  ResponseEntity<BackupService.Status> status(HttpServletRequest request) {
    var actor = superAdmin((Principal) request.getAttribute("principal"));
    return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(backups.status(actor.id()));
  }

  @PostMapping("/admin/backup")
  ResponseEntity<BackupService.Status> start(HttpServletRequest request) {
    var actor = superAdmin((Principal) request.getAttribute("principal"));
    return ResponseEntity.accepted().header(HttpHeaders.CACHE_CONTROL, "no-store").body(backups.start(actor.id()));
  }

  @GetMapping("/auth/admin/backup-download/{id}")
  void download(HttpServletRequest request, HttpServletResponse response, @PathVariable UUID id,
                @CookieValue(name = AdminSessionController.COOKIE, required = false) String session) throws IOException {
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cross-site downloads are unavailable.");
    }
    var actor = superAdmin(tokens.backupDownloadUser(session));
    var download = backups.open(actor.id(), id);
    try (var stream = download.stream()) {
      audit.record(actor, AuditEvents.Action.EXPORT, AuditEvents.Resource.BACKUP, id.toString(), download.filename(),
          Map.of("bytes", download.bytes()));
      response.setContentType("application/octet-stream");
      response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
          ContentDisposition.attachment().filename(download.filename()).build().toString());
      response.setHeader("X-Content-Type-Options", "nosniff");
      response.setHeader("X-Accel-Buffering", "no");
      response.setContentLengthLong(download.bytes());
      stream.transferTo(response.getOutputStream());
    } finally {
      backups.release();
    }
  }

  private static Principal superAdmin(Principal actor) {
    if (actor == null || !"SUPER_ADMIN".equals(actor.role())) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only super admins can manage database backups.");
    }
    return actor;
  }
}
