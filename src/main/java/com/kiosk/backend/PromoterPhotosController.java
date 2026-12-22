package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.*;

@RestController
@RequestMapping("/api/v1")
class PromoterPhotosController {
  private static final int PAGE_SIZE = 24;
  private final JdbcTemplate db;
  private final PromoterPhotoFiles files;

  PromoterPhotosController(JdbcTemplate db, PromoterPhotoFiles files) {
    this.db = db;
    this.files = files;
  }

  record Submission(String uploadId, String kind, String source, String capturedAt, Double latitude,
                    Double longitude, Double accuracyMeters, String locationAt, String note, String punchId) {}
  record Photo(String id, String kind, String source, String imageUrl, String promoterId, String promoterName,
               String employeeCode, String locationId, String locationName, String timezone, Instant capturedAt,
               Instant uploadedAt, Double latitude, Double longitude, Double accuracyMeters, Instant locationAt,
               String note, String punchId) {}
  record GalleryPage(List<Photo> items, String nextBefore) {}

  @PostMapping(value = "/promoter/photos", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @Transactional
  Photo upload(HttpServletRequest request, @RequestParam("file") MultipartFile file, @ModelAttribute Submission submission) {
    Principal actor = actor(request);
    if (!"PROMOTER".equals(actor.role()) || actor.promoterId() == null) throw forbidden();
    String promoterId = actor.promoterId();
    String uploadId = uuid(submission.uploadId()).toString();
    String kind = kind(submission.kind());
    // The punch and its captures can arrive independently. Each capture has its own retry key.
    boolean punch = "PUNCH_IN".equals(kind);
    boolean issue = "ISSUE".equals(kind);
    String punchId = punch ? uuid(submission.punchId()).toString() : null;
    var locks = db.queryForList("SELECT id FROM promoters WHERE id=? FOR UPDATE", String.class, promoterId);
    if (locks.isEmpty()) throw missing();
    var existing = db.query("SELECT * FROM promoter_photos WHERE promoter_id=? AND upload_id=?",
        PromoterPhotosController::photo, promoterId, uploadId);
    if (!existing.isEmpty()) {
      if (!kind.equals(existing.get(0).kind()) || !Objects.equals(punchId, existing.get(0).punchId())) throw invalid("Photo upload ID already used.");
      return existing.get(0);
    }

    boolean work = "WORK".equals(kind) || punch;
    String source = submission.source();
    if (!"CAMERA".equals(source) && !"GALLERY".equals(source)) throw invalid("Choose the camera or gallery.");
    if ((punch || issue) && !"CAMERA".equals(source)) throw invalid("Take a new camera photo.");
    Instant now = Instant.now();
    OffsetDateTime capturedAt = "CAMERA".equals(source) ? time(submission.capturedAt(), now, "camera time") : null;
    OffsetDateTime locationAt = work ? time(submission.locationAt(), now, "GPS time") : null;
    if (work && (!inRange(submission.latitude(), -90, 90) || !inRange(submission.longitude(), -180, 180)
        || !inRange(submission.accuracyMeters(), 0.01, 10_000) || locationAt.toInstant().isBefore(now.minusSeconds(300)))) {
      throw invalid("A fresh GPS fix is required for a work photo.");
    }
    if (punch && Math.abs(java.time.Duration.between(capturedAt, locationAt).toSeconds()) > 90)
      throw invalid("Take another photo with a fresh GPS fix.");
    String note = Objects.toString(submission.note(), "").strip();
    if (issue && note.isBlank()) throw invalid("Describe the issue.");
    if (note.length() > 300) throw invalid("Enter a note of up to 300 characters.");
    var assignment = db.queryForMap("SELECT name,employee_code,location_id,location,shift_timezone FROM promoter_details WHERE id=?", promoterId);
    if (work && assignment.get("location_id") == null)
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Assign a kiosk before uploading work photos.");

    UUID id = UUID.randomUUID();
    var image = files.read(file);
    files.save(kind, id, image);
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override public void afterCompletion(int status) {
        if (status == STATUS_ROLLED_BACK) files.discard(kind, id);
      }
    });
    db.update("""
        INSERT INTO promoter_photos(id,promoter_id,upload_id,kind,source,image_url,promoter_name,employee_code,
          location_id,location_name,timezone,captured_at,uploaded_at,latitude,longitude,accuracy_meters,location_at,note,punch_id)
        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """, id.toString(), promoterId, uploadId, kind, source, "/api/v1/photos/" + id,
        assignment.get("name"), assignment.get("employee_code"), assignment.get("location_id"), assignment.get("location"),
        assignment.get("shift_timezone"), capturedAt, Instant.now().atOffset(ZoneOffset.UTC),
        work ? submission.latitude() : null, work ? submission.longitude() : null,
        work ? submission.accuracyMeters() : null, locationAt, note.isBlank() ? null : note, punchId);
    return find(id);
  }

  record Issue(Photo photo, String mobile, String email, Instant resolvedAt, String resolvedBy, String resolution) {}
  record Resolution(String note) {}

  @DeleteMapping("/admin/promoter-photos/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @Transactional
  void delete(HttpServletRequest request, @PathVariable UUID id) {
    var admin = actor(request);
    if (!AccessRoles.isPromoterManager(admin.role())) throw forbidden();
    var photo = find(id);
    if (db.update("""
        UPDATE promoter_photos SET deleted_at=CURRENT_TIMESTAMP, deleted_by=?
        WHERE id=? AND deleted_at IS NULL
        """, admin.id(), photo.id()) == 0) return;
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override public void afterCommit() {
        files.discard(photo.kind(), id);
      }
    });
  }

  @GetMapping("/admin/promoter-issues")
  List<Issue> issues(HttpServletRequest request, @RequestParam(defaultValue="false") boolean resolved,
                     @RequestParam(required=false) UUID before) {
    if (!AccessRoles.isPromoterManager(actor(request).role())) throw forbidden();
    var args = new ArrayList<Object>();
    String cursor = "";
    if (before != null) {
      var last = find(before);
      var at = last.uploadedAt().atOffset(ZoneOffset.UTC);
      cursor = " AND (f.uploaded_at < ? OR (f.uploaded_at = ? AND f.id < ?))";
      Collections.addAll(args, at, at, last.id());
    }
    return db.query("""
        SELECT f.*, p.mobile, p.email FROM promoter_photos f JOIN promoters p ON p.id=f.promoter_id
        WHERE f.kind='ISSUE' AND f.deleted_at IS NULL AND f.resolved_at IS
        """ + (resolved ? " NOT NULL" : " NULL") + cursor + " ORDER BY f.uploaded_at DESC,f.id DESC LIMIT 25",
        (row,i) -> new Issue(photo(row,i),row.getString("mobile"),row.getString("email"),
            readTime(row,"resolved_at"),row.getString("resolved_by"),row.getString("resolution")), args.toArray());
  }

  @PostMapping("/admin/promoter-issues/{id}/resolve")
  Map<String,Boolean> resolve(HttpServletRequest request, @PathVariable UUID id, @RequestBody Resolution resolution) {
    var admin = actor(request);
    if (!AccessRoles.isPromoterManager(admin.role())) throw forbidden();
    String note = Objects.toString(resolution.note(),"").strip();
    if (note.isEmpty() || note.length()>500) throw invalid("Enter a resolution of up to 500 characters.");
    if (db.update("""
        UPDATE promoter_photos SET resolved_at=CURRENT_TIMESTAMP, resolved_by=?, resolution=?
        WHERE id=? AND kind='ISSUE' AND resolved_at IS NULL AND deleted_at IS NULL
        """,admin.id(),note,id.toString())==0)
      throw new ResponseStatusException(HttpStatus.CONFLICT,"Issue already resolved or unavailable. Refresh the list.");
    return Map.of("resolved",true);
  }

  @GetMapping("/admin/promoter-photos")
  GalleryPage gallery(HttpServletRequest request, @RequestParam(required = false) String kind,
                      @RequestParam(required = false) UUID before) {
    if (!AccessRoles.isPromoterManager(actor(request).role())) throw forbidden();
    return page(kind, before, null);
  }

  @GetMapping("/promoter/photos")
  GalleryPage ownGallery(HttpServletRequest request, @RequestParam(required = false) String kind,
                         @RequestParam(required = false) UUID before) {
    var promoter = actor(request);
    if (!"PROMOTER".equals(promoter.role()) || promoter.promoterId() == null) throw forbidden();
    return page(kind, before, promoter.promoterId());
  }

  private GalleryPage page(String kind, UUID before, String owner) {
    var query = new StringBuilder("SELECT * FROM promoter_photos WHERE deleted_at IS NULL");
    var args = new ArrayList<Object>();
    if (owner != null) {
      query.append(" AND promoter_id=?");
      args.add(owner);
    }
    if (kind != null) {
      query.append(" AND kind=?");
      args.add(kind(kind));
    }
    if (before != null) {
      var cursor = find(before);
      if (owner != null && !owner.equals(cursor.promoterId())) throw missing();
      var time = cursor.uploadedAt().atOffset(ZoneOffset.UTC);
      query.append(" AND (uploaded_at < ? OR (uploaded_at = ? AND id < ?))");
      Collections.addAll(args, time, time, cursor.id());
    }
    query.append(" ORDER BY uploaded_at DESC,id DESC LIMIT ?");
    args.add(PAGE_SIZE + 1);
    var rows = db.query(query.toString(), PromoterPhotosController::photo, args.toArray());
    if (rows.size() <= PAGE_SIZE) return new GalleryPage(rows, null);
    return new GalleryPage(rows.subList(0, PAGE_SIZE), rows.get(PAGE_SIZE - 1).id());
  }

  @GetMapping("/photos/{id}")
  ResponseEntity<Resource> image(HttpServletRequest request, @PathVariable UUID id,
                                 @RequestParam(defaultValue = "false") boolean thumbnail) {
    Principal actor = actor(request);
    Photo photo = db.query("SELECT * FROM promoter_photos WHERE id=? AND deleted_at IS NULL",
        PromoterPhotosController::photo, id.toString()).stream().findFirst()
        .orElseThrow(PromoterPhotosController::missing);
    if (!AccessRoles.isPromoterManager(actor.role()) && !photo.promoterId().equals(actor.promoterId())) throw missing();
    var path = files.path(photo.kind(), id, thumbnail);
    if (!Files.isRegularFile(path)) throw missing();
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_JPEG)
        .header("X-Content-Type-Options", "nosniff").body(new FileSystemResource(path));
  }

  // Deleted records remain valid pagination cursors and retain their upload IDs.
  private Photo find(UUID id) {
    return db.query("SELECT * FROM promoter_photos WHERE id=?", PromoterPhotosController::photo, id.toString())
        .stream().findFirst().orElseThrow(PromoterPhotosController::missing);
  }

  private static Photo photo(ResultSet row, int index) throws SQLException {
    return new Photo(row.getString("id"), row.getString("kind"), row.getString("source"), row.getString("image_url"),
        row.getString("promoter_id"), row.getString("promoter_name"), row.getString("employee_code"), row.getString("location_id"),
        row.getString("location_name"), row.getString("timezone"), readTime(row, "captured_at"), readTime(row, "uploaded_at"),
        row.getObject("latitude", Double.class), row.getObject("longitude", Double.class), row.getObject("accuracy_meters", Double.class),
        readTime(row, "location_at"), row.getString("note"), row.getString("punch_id"));
  }

  private static Instant readTime(ResultSet row, String field) throws SQLException {
    var time = row.getObject(field, OffsetDateTime.class);
    return time == null ? null : time.toInstant();
  }

  private static String kind(String value) {
    if ("ISSUE".equals(value) || "PROFILE".equals(value) || "WORK".equals(value) || "PUNCH_IN".equals(value)) return value;
    throw invalid("Choose a profile, work, or punch-in photo.");
  }

  private static boolean inRange(Double value, double minimum, double maximum) {
    return value != null && value >= minimum && value <= maximum;
  }

  private static OffsetDateTime time(String value, Instant now, String label) {
    if (value == null) throw invalid("Missing " + label + ".");
    try {
      Instant timestamp = Instant.parse(value);
      if (timestamp.isAfter(now.plusSeconds(300))) throw invalid("Check the phone clock for the " + label + ".");
      return timestamp.atOffset(ZoneOffset.UTC);
    } catch (DateTimeParseException error) {
      throw invalid("Invalid " + label + ".");
    }
  }

  private static UUID uuid(String value) {
    if (value == null) throw invalid("Missing photo upload ID.");
    try {
      return UUID.fromString(value);
    } catch (IllegalArgumentException error) {
      throw invalid("Invalid photo upload ID.");
    }
  }

  private static Principal actor(HttpServletRequest request) {
    if (request.getAttribute("principal") instanceof Principal principal) return principal;
    throw forbidden();
  }

  private static ResponseStatusException forbidden() {
    return new ResponseStatusException(HttpStatus.FORBIDDEN, "Insufficient role.");
  }

  private static ResponseStatusException missing() {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, "Photo not found.");
  }

  private static ResponseStatusException invalid(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }
}
