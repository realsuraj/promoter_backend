package com.kiosk.backend;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.kiosk.backend.AuditEvents.Action.UPDATE;
import static com.kiosk.backend.AuditEvents.Resource.PROMOTER;

final class PromoterCoordinateRequests {
  record Submission(String promoterId, String locationId, BigDecimal latitude, BigDecimal longitude, Double accuracyMeters,
      Instant capturedAt, Boolean mockLocation) {}
  record Review(String decision) {}

  private final JdbcTemplate database;
  private final AuditEvents audit;

  PromoterCoordinateRequests(JdbcTemplate database, AuditEvents audit) {
    this.database = database;
    this.audit = audit;
  }

  Map<String, String> submit(Principal actor, Submission submission) {
    String promoterId = actor.promoterId();
    if (!Objects.equals(promoterId, submission.promoterId())) {
      throw conflict("The signed-in promoter changed. Refresh your profile and try again.");
    }
    var assignment = lockPromoter(promoterId);
    String locationId = (String) assignment.get("location_id");
    if (locationId == null || !locationId.equals(submission.locationId()) || !"Active".equals(assignment.get("status"))) {
      throw conflict("Your kiosk assignment changed or is unavailable. Refresh your profile and try again.");
    }
    var pending = database.queryForList("""
        SELECT id FROM promoter_coordinate_requests WHERE promoter_id=? AND location_id=? AND status='PENDING'
        """, String.class, promoterId, locationId);
    if (!pending.isEmpty()) return Map.of("id", pending.get(0), "status", "PENDING");

    Instant now = Instant.now();
    Double accuracy = submission.accuracyMeters();
    Instant capturedAt = submission.capturedAt();
    if (!inRange(submission.latitude(), 90) || !inRange(submission.longitude(), 180) ||
        !Boolean.FALSE.equals(submission.mockLocation()) || accuracy == null || !(accuracy > 0 && accuracy <= 100) ||
        capturedAt == null || Duration.between(capturedAt, now).abs().compareTo(Duration.ofMinutes(2)) > 0) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Get a fresh, accurate GPS fix while standing at the kiosk.");
    }
    String id = UUID.randomUUID().toString();
    database.update("""
        INSERT INTO promoter_coordinate_requests(id,promoter_id,location_id,latitude,longitude,accuracy_meters,captured_at,status)
        VALUES(?,?,?,?,?,?,?,'PENDING')
        """, id, promoterId, locationId, submission.latitude(), submission.longitude(), accuracy, capturedAt.atOffset(ZoneOffset.UTC));
    return Map.of("id", id, "status", "PENDING");
  }

  Map<String, String> review(Principal actor, String promoterId, String id, Review review) {
    String decision = review.decision();
    if (!"APPROVED".equals(decision) && !"REJECTED".equals(decision)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose Approve or Reject.");
    }
    var promoter = lockPromoter(promoterId);
    var requests = database.queryForList("""
        SELECT latitude,longitude,location_id,status FROM promoter_coordinate_requests WHERE id=? AND promoter_id=?
        """, id, promoterId);
    if (requests.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Coordinate request not found.");
    var request = requests.get(0);
    if (decision.equals(request.get("status"))) return Map.of("status", decision);
    if (!"PENDING".equals(request.get("status")) || !"Active".equals(promoter.get("status")) ||
        !Objects.equals(promoter.get("location_id"), request.get("location_id"))) {
      throw conflict("This request is no longer pending for the promoter’s current location. Refresh the promoter list.");
    }

    var before = new LinkedHashMap<String, Object>();
    var after = new LinkedHashMap<String, Object>();
    before.put("coordinateRequestStatus", "PENDING");
    after.put("coordinateRequestStatus", decision);
    if ("APPROVED".equals(decision)) {
      for (String field : new String[] {"latitude", "longitude"}) {
        before.put(field, promoter.get(field));
        after.put(field, request.get(field));
      }
      database.update("UPDATE promoters SET latitude=?,longitude=? WHERE id=?", request.get("latitude"), request.get("longitude"), promoterId);
    }
    database.update("UPDATE promoter_coordinate_requests SET status=?,reviewed_at=CURRENT_TIMESTAMP,reviewed_by=? WHERE id=?",
        decision, actor.id(), id);
    audit.change(actor, UPDATE, PROMOTER, promoterId, (String) promoter.get("name"), before, after,
        Map.of("coordinateRequestId", id, "locationId", request.get("location_id")));
    return Map.of("status", decision);
  }

  String latestStatus(String promoterId, Object locationId) {
    if (locationId == null) return null;
    return database.queryForList("""
        SELECT status FROM promoter_coordinate_requests WHERE promoter_id=? AND location_id=?
        ORDER BY submitted_at DESC,id DESC LIMIT 1
        """, String.class, promoterId, locationId).stream()
        .filter(status -> !"CANCELLED".equals(status)).findFirst().orElse(null);
  }

  Map<String, Map<String, Object>> pendingByPromoter() {
    var pending = new HashMap<String,Map<String,Object>>();
    database.query("""
        SELECT r.id,r.promoter_id,r.latitude,r.longitude,r.accuracy_meters,r.captured_at,r.submitted_at
        FROM promoter_coordinate_requests r JOIN promoters p ON p.id=r.promoter_id AND p.location_id=r.location_id
        WHERE r.status='PENDING' AND p.status='Active'
        """, row -> {
      pending.put(row.getString("promoter_id"), Map.of("id", row.getString("id"),
          "latitude", row.getBigDecimal("latitude"), "longitude", row.getBigDecimal("longitude"),
          "accuracyMeters", row.getDouble("accuracy_meters"),
          "capturedAt", row.getObject("captured_at", OffsetDateTime.class).toInstant().toString(),
          "submittedAt", row.getObject("submitted_at", OffsetDateTime.class).toInstant().toString()));
    });
    return pending;
  }

  void cancelPending(Principal actor, String promoterId) {
    database.update("""
        UPDATE promoter_coordinate_requests SET status='CANCELLED',reviewed_at=CURRENT_TIMESTAMP,reviewed_by=?
        WHERE promoter_id=? AND status='PENDING'
        """, actor.id(), promoterId);
  }

  private Map<String, Object> lockPromoter(String id) {
    return database.queryForList("SELECT name,location_id,status,latitude,longitude FROM promoters WHERE id=? FOR UPDATE", id)
        .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"Promoter not found."));
  }

  private static boolean inRange(BigDecimal value, int limit) {
    return value != null && value.abs().compareTo(BigDecimal.valueOf(limit)) <= 0;
  }

  private static ResponseStatusException conflict(String message) {
    return new ResponseStatusException(HttpStatus.CONFLICT,message);
  }
}
